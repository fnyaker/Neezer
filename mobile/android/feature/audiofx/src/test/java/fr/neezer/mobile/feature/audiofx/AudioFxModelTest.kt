package fr.neezer.mobile.feature.audiofx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The effects card's rules, on the JVM over [FakeAudioFx]: every control writes
 * once and draws what the store answered, a refused write puts the old value back
 * and says why, and the meter runs only while the card is open.
 *
 * The numbers in the assertions are the ones the SPA's own rules produce
 * (`webapp/test/eqpresets.test.mjs`, `test/eq/run.mjs`).
 */
class AudioFxModelTest {
    @Test
    fun theCardReadsItsStateOnceAndShowsIt() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        assertNull("nothing is drawn before the first read", model.state)
        model.start()
        val state = model.state!!
        assertEquals(listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f), state.bands)
        assertEquals(0.35f, state.bass, 1e-6f)
        assertEquals("the chain matches « Basses+ »", "bass", model.selectedId())
        assertTrue("opening the card writes nothing", backend.writes.isEmpty())
    }

    @Test
    fun everyControlWritesOnceAndTheStoreAnswers() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()

        model.setEqEnabled(false)
        assertFalse(model.state!!.eqEnabled)
        assertEquals("eq=false", backend.writes.last())

        model.setBand(4, 9f)
        assertEquals(9f, model.state!!.bands[4])
        assertEquals("band:4=9.0", backend.writes.last())

        model.setBass(1.7f)
        assertEquals("the bass is a 0..1 lift", 1f, model.state!!.bass, 1e-6f)

        model.setBalance(2f)
        assertEquals(1f, model.state!!.balance)

        model.setMono(true)
        assertTrue(model.state!!.mono)

        model.setNormalization("high")
        assertEquals("high", model.state!!.normalization)

        model.setCrossfade(true, 4f)
        assertEquals(4f, model.state!!.crossfadeS)
        model.setSkipFade(false, 1.5f)
        assertFalse(model.state!!.crossfadeOnSkip)

        model.setTrim(false)
        assertFalse(model.state!!.trim)

        // Whole dB inside the web's −70…−25, whatever the thumb's fraction gave.
        model.setTrimDb(-52.6f)
        assertEquals(-53, model.state!!.trimDb)
        model.setTrimDb(-90f)
        assertEquals(-70, model.state!!.trimDb)

        model.setOutput("direct")
        assertEquals("direct", model.state!!.output)
    }

    @Test
    fun aRefusedWritePutsTheOldValueBackAndKeepsTheCause() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        val before = model.state!!
        backend.failure = IllegalStateException("Le moteur audio n'a pas démarré")
        model.setEqEnabled(false)
        assertEquals("the value goes back to what it was", before, model.state)
        assertNotNull(model.failure)
        assertEquals("Le moteur audio n'a pas démarré", model.failure)
        assertFalse(model.busy)
    }

    /** MOBILEKT03-F3: a refused drag is ONE toast, not one per pointer event. */
    @Test
    fun aRefusedDragRaisesOneToastNotOnePerEvent() {
        fr.neezer.mobile.designsystem.NzToasts.clear()
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        backend.failure = IllegalStateException("Le moteur audio n'a pas démarré")
        listOf(0.2f, 0.3f, 0.4f, 0.5f).forEach { model.setVolume(it) }
        assertEquals(1, fr.neezer.mobile.designsystem.NzToasts.toasts.size)
        fr.neezer.mobile.designsystem.NzToasts.clear()
    }

    @Test
    fun aPresetIsAppliedSavedUpdatedAndDeleted() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()

        val car = model.state!!.presets.first { it.id == "p-car" }
        model.usePreset(car)
        assertEquals("p-car", model.selected)
        assertEquals("p-car", model.state!!.activePreset)

        model.openNaming()
        assertEquals("", model.draftName)
        model.editName("Casque nommé bien trop longtemps pour quarante caractères")
        assertEquals("40 characters at most", 40, model.draftName!!.length)
        model.confirmSave()
        assertNull("the field closes on success", model.draftName)
        assertEquals("p-new", model.selected)
        assertTrue(model.state!!.presets.any { it.name.startsWith("Casque") })

        model.updateSelected()
        assertTrue(backend.writes.contains("update=p-new"))

        model.deletePreset(model.state!!.presets.first { it.id == "p-new" })
        assertNull(model.selected)
        assertTrue(model.state!!.presets.none { it.id == "p-new" })
        val toast = fr.neezer.mobile.designsystem.NzToasts.toasts.last()
        assertEquals("Annuler", toast.actionLabel)
        toast.onAction!!()
        assertTrue("« Annuler » gives it back", model.state!!.presets.any { it.id == "p-new" })
        assertEquals("save, update, delete, undo: each goes to the account", List(4) { true }, backend.syncs)
        fr.neezer.mobile.designsystem.NzToasts.clear()

        // An empty name saves nothing at all.
        model.openNaming()
        model.confirmSave()
        assertNotNull("the field stays open", model.draftName)
    }

    /** In the sheet a tap is heard at once; « Revenir » gives back what played. */
    @Test
    fun aPresetIsTriedAndGivenBack() {
        val backend = FakeAudioFx(state = FxFixtures.state(activePreset = "bass"))
        val model = AudioFxModel(backend)
        model.start()
        val was = model.state!!.bands
        model.openPresets()
        assertFalse(model.tried)
        model.usePreset(model.state!!.presets.first { it.id == "p-car" })
        assertTrue("the sheet stays for the next one", model.choosing)
        assertTrue(model.tried)
        model.revertPreset()
        assertEquals(was, model.state!!.bands)
        assertEquals("bass", model.selectedId())
        assertFalse(model.tried)
        assertTrue("a preset tried is not a preset changed", backend.syncs.isEmpty())
    }

    /** What the account brought is drawn; what it refused is said. */
    @Test
    fun theAccountsAnswerReachesTheCard() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        backend.state = backend.state.copy(presets = backend.state.presets.filter { it.builtin })
        backend.account = uniffi.nz_ffi.FxSynced(changed = true, refused = 200u)
        model.syncPresets()
        assertTrue(model.state!!.presets.all { it.builtin })
        assertEquals(FxCopy.accountFull(200), fr.neezer.mobile.designsystem.NzToasts.toasts.last().text)
        fr.neezer.mobile.designsystem.NzToasts.clear()
    }

    /** Fifty presets: favourites, mine, built-ins; the last chosen first, or by name. */
    @Test
    fun theSheetsGroups() {
        val list = FxFixtures.presets() + FxFixtures.presets().first { it.id == "p-car" }
            .copy(id = "p-ete", name = "Été", fav = true)
        val used = mapOf("p-night" to 5L)
        val recent = presetGroups(list, used = used)
        assertEquals(listOf(FxCopy.FAVOURITES, FxCopy.MINE, FxCopy.BUILTINS), recent.map { it.title })
        assertEquals(listOf("Nuit", "Voiture"), recent[1].items.map { it.name })
        assertEquals("flat", recent[2].items.first().id)
        val named = presetGroups(list.map { it.copy(fav = false) }, byName = true, used = used)
        assertEquals(listOf("Été", "Nuit", "Voiture"), named[0].items.map { it.name })
        assertEquals(listOf("Été"), presetGroups(list, "ete").flatMap { it.items }.map { it.name })
        assertTrue(presetGroups(list, "zzz").isEmpty())
    }

    /**
     * The keyboard's « OK » and the button are the same `confirmSave`
     * (`AudioEffects.svelte#onNameKey`): a quick double « OK » — the key, then
     * the button that is still under the finger — saves the preset ONCE.
     */
    @Test
    fun aDoubleConfirmSavesThePresetOnce() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        model.openNaming()
        model.editName("  Casque  ")
        model.confirmSave()
        model.confirmSave()
        assertEquals(listOf("save=Casque"), backend.writes.filter { it.startsWith("save=") })
        assertNull(model.draftName)
        fr.neezer.mobile.designsystem.NzToasts.clear()
    }

    @Test
    fun theMeterRunsOnlyWhileTheCardIsOpen() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        assertFalse(backend.meterSubscribed)

        model.openMeter()
        assertTrue(backend.meterSubscribed)
        assertNull("a new visit waits for its own first reading", model.meter)
        backend.pushFrame(FxFixtures.measured())
        assertNotNull(model.meter)
        assertEquals(7.3, model.meter!!.peakDb, 1e-9)
        assertEquals("sure", model.risk)

        model.closeMeter()
        assertTrue(backend.meterStopped)
        assertFalse(backend.meterSubscribed)
        assertNull("a closed card keeps no reading", model.meter)
        // Opening twice does not double the subscription.
        val before = backend.subscribeCalls
        model.openMeter()
        model.openMeter()
        assertTrue(backend.meterSubscribed)
        assertEquals("two opens are one subscription", before + 1, backend.subscribeCalls)
    }

    /** The bar keeps the person's gain; the automatic one follows the title. */
    @Test
    fun theAutomaticGainFollowsTheTitleAndGivesTheBarBack() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        model.setGain(3f)
        assertEquals(3f, model.gainDb, 0f)
        assertEquals("sure", model.risk)

        model.setGainAuto(true)
        model.openMeter()
        backend.pushFrame(FxFixtures.measured(risk = "none", gain = -4.2))
        assertEquals("this title's", -4.2f, model.gainDb, 1e-4f)
        assertEquals("none", model.risk)
        backend.pushFrame(FxFixtures.measured(risk = "none", gain = -1.5))
        assertEquals("the next title's, at once", -1.5f, model.gainDb, 1e-4f)

        model.setGainAuto(false)
        assertEquals("the person's own value waited", 3f, model.gainDb, 0f)
        assertEquals(listOf("gain=3.0", "gainAuto=true", "gainAuto=false"), backend.writes)
    }

    /**
     * The card's « Volume » row (`AudioEffects.svelte`): the slider is the
     * player's own level, a move unmutes, the button mutes and gives the level
     * back, and a visit re-reads what the player bar changed meanwhile.
     */
    @Test
    fun theVolumeRowDrivesThePlayersOwnLevel() {
        val backend = FakeAudioFx(level = 0.6f, muted = true)
        val model = AudioFxModel(backend)
        model.start()
        assertEquals(0.6f, model.level, 1e-6f)
        assertTrue("muted on the player, muted on the card", model.muted)

        model.setVolume(0.4249f)
        assertEquals("a hundredth, like the SPA's step", 0.42f, backend.level, 1e-6f)
        assertFalse("a level unmutes", model.muted)
        assertFalse(backend.muted)

        model.toggleMute()
        assertTrue(model.muted)
        assertTrue(backend.muted)
        assertEquals("the level is kept under the mute", 0.42f, model.level, 1e-6f)

        // The player bar moved it while the card was closed.
        backend.level = 0.9f
        backend.muted = false
        model.start()
        assertEquals(0.9f, model.level, 1e-6f)
        assertFalse(model.muted)
    }

    @Test
    fun theReadoutsAreFrenchAndNeverSayMinusZero() {
        assertEquals("\u221212,0 dB", FxFormat.db(-12.04))
        assertEquals("0,0 dB", FxFormat.db(0.0, plus = true))
        assertEquals("+6,0 dB", FxFormat.db(6.0, plus = true))
        assertEquals("0,0 dB", FxFormat.db(-0.02))
        assertEquals("+6", FxFormat.gain(6f))
        assertEquals("\u22123", FxFormat.gain(-3f))
        assertEquals("0", FxFormat.gain(0f))
        assertEquals("6,0 s", FxFormat.fade(6f))
        assertEquals("enchaîné direct", FxFormat.fade(0f))
        assertEquals("1,5 s", FxFormat.skipFade(1.5f))
        assertEquals("coupe douce", FxFormat.skipFade(0f))
        assertEquals("16k", FxFormat.frequency(16_000))
        assertEquals("62", FxFormat.frequency(62))
        assertEquals("35 %", FxFormat.percent(0.35f))
    }
}
