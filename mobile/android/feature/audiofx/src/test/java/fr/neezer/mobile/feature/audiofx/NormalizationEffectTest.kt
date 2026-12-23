package fr.neezer.mobile.feature.audiofx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * **The normalization control reaches the player.** The card's rule, on the JVM
 * over [FakeAudioFx]: picking « Élevée » is ONE call to the backend carrying
 * `"high"`, and the card redraws the segment that was picked.
 *
 * This is the link the older tests could not see: they checked that the drawn
 * string came back (`AudioFxModelTest.theCardReadsItsStateOnceAndShowsIt`), never
 * that the tap reached `PlayerApi.fxSetNormalization`. The sample half of the
 * proof is `nz-core`'s `the_normalisation_gain_lowers_the_samples_by_the_expected_db`
 * and `nz-ffi`'s `fx_set_normalization_reaches_the_live_player`; this file holds
 * the screen's end of the same contract (`docs/agents/mobile.md`, T6).
 */
class NormalizationEffectTest {
    @Test
    fun pickingAHighLevelCallsThePlayerOnceAndMovesToThatNotch() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        // The card opens on the store's own value: no write, no call.
        assertEquals("medium", model.state!!.normalization)
        assertEquals(emptyList<String>(), backend.writes)

        model.setNormalization("high")

        // The CALL, not the rendered text: the level the person picked, once.
        assertEquals(listOf("norm=high"), backend.writes)
        // The store answered and the card draws it: « Élevée » is the last notch.
        val state = model.state!!
        assertEquals("high", state.normalization)
        assertEquals(
            4,
            FxCopy.NORM_NOTCHES.indexOfFirst { it.second == state.normalization },
        )
        assertEquals("Élevée", FxCopy.NORM_NOTCHES[4].first)
        // A refused write (the core is gone) puts the old level back and says
        // why: the card never claims a setting the engine did not take.
        backend.failure = IllegalStateException("Le moteur audio n'a pas démarré")
        model.setNormalization("low")
        assertEquals("high", model.state!!.normalization)
        assertEquals("Le moteur audio n'a pas démarré", model.failure)
    }

    @Test
    fun everyLevelOfTheCardIsTheChainsOwnWord() {
        // The five notches are the engine's own, in its spelling (`nz-core`'s
        // `Normalization::parse`): a typo would be an unknown value, and mean off.
        // The middle one is « Normale »; « off » is the switch, not a notch.
        assertEquals(
            listOf("low", "low-medium", "medium", "medium-high", "high"),
            FxCopy.NORM_NOTCHES.map { it.second },
        )
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        for ((index, level) in FxCopy.NORM_NOTCHES.withIndex()) {
            model.setNormalization(level.second)
            assertEquals(level.second, model.state!!.normalization)
            assertEquals(index, FxCopy.NORM_NOTCHES.indexOfFirst { it.second == model.state!!.normalization })
            assertNull(model.failure)
        }
    }
}
