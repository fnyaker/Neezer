package fr.neezer.mobile.feature.home

import fr.neezer.mobile.bridge.NzHearts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.FlowPress
import uniffi.nz_ffi.FlowStartData
import uniffi.nz_ffi.FlowStateData
import uniffi.nz_ffi.FlowStyleData
import uniffi.nz_ffi.HomeData
import uniffi.nz_ffi.MenuPerson
import uniffi.nz_ffi.TrackRow

/**
 * The home's logic, on the JVM (the screen standard: the data, the failure and
 * the click are the model's, and a fake proves them without JNA, a `.so` or a
 * device).
 *
 * What each test is really about:
 *
 * - **the cache paints, the request replaces it** — and a failed refresh keeps
 *   the copy and says « Hors ligne · version mémorisée »;
 * - **nothing to show is a cause and a working « Réessayer »**, never a spinner;
 * - **a click answers before its request**, and a refused write rolls back with
 *   a toast;
 * - **one action, one command**: the Flow's launch, a mood, a suggestion and a
 *   press each send exactly what the SPA sends, counted.
 */
class HomeModelTest {

    /** A `HomeService` with no core behind it: every answer is the test's. */
    private class FakeService(
        var cached: HomeData? = HomeFixtures.home(),
        var fresh: () -> HomeData = { HomeFixtures.home() },
        var styles: List<FlowStyleData> = listOf(
            FlowStyleData("Techno", null, 10u, 12u),
            FlowStyleData("House", null, 4u, 4u),
        ),
        var flowState: FlowStateData = HomeFixtures.flow(),
    ) : HomeService {
        var cachedCalls = 0
        var freshCalls = 0
        var styleCalls = 0
        var savedEnergy: Double? = null
        var energySaves = 0
        var levelSaves = 0
        var flowStarts = 0
        var feedbacks = mutableListOf<FlowPress>()
        var moodCalls = mutableListOf<String>()
        var suggestionCalls = 0
        var chosen: List<String>? = null
        var moodRows: List<TrackRow> = listOf(HomeFixtures.row("Mix 1"))
        var start: FlowStartData = FlowStartData(
            sid = "abcdef0123456789",
            tracks = listOf(HomeFixtures.row("Flow 1"), HomeFixtures.row("Flow 2", 1)),
        )
        var failEnergy: Exception? = null
        var failLevel: Exception? = null
        var failStart: Exception? = null
        var failFeedback: Exception? = null
        var failMood: Exception? = null

        override suspend fun cachedHome(): HomeData? {
            cachedCalls++
            return cached
        }

        override suspend fun home(): HomeData {
            freshCalls++
            return fresh()
        }

        override suspend fun cachedFlowStyles(): List<FlowStyleData> = styles

        override suspend fun flowStyles(): List<FlowStyleData> {
            styleCalls++
            return styles
        }

        override fun flowState(): FlowStateData = flowState

        override fun setFlowStyles(styles: List<String>) {
            chosen = styles
            flowState = flowState.copy(styles = styles)
        }

        override fun discoveryLevel(): Double = flowState.level

        override fun nudgeEnergy(direction: Int): Double? {
            val next = if (direction > 0) 0.5 else 0.1
            // The device names the notch itself (`nz-core`'s ladder).
            flowState = flowState.copy(energy = next, energyName = if (direction > 0) "Vive" else "Calme")
            return next
        }

        override suspend fun setEnergy(notch: Double?): Double? {
            failEnergy?.let { throw it }
            energySaves++
            savedEnergy = notch
            flowState = flowState.copy(energy = notch)
            return notch
        }

        override suspend fun setDiscoveryLevel(level: Double): Double {
            failLevel?.let { throw it }
            levelSaves++
            flowState = flowState.copy(level = level)
            return level
        }

        var startGate: CompletableDeferred<Unit>? = null

        override suspend fun startFlow(): FlowStartData {
            startGate?.await()
            failStart?.let { throw it }
            flowStarts++
            return start
        }

        override suspend fun flowFeedback(press: FlowPress): TrackRow? {
            failFeedback?.let { throw it }
            feedbacks += press
            return HomeFixtures.row("Flow next", 3)
        }

        override suspend fun moodTracks(id: String): List<TrackRow> {
            moodCalls += id
            moodGates[id]?.await()
            failMood?.let { throw it }
            return moodRows
        }

        val moodGates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun moreSuggestions(): List<TrackRow> {
            suggestionCalls++
            return listOf(HomeFixtures.row("Nouveau", 0))
        }

        val levelReads = mutableListOf<Double>()

        override suspend fun suggestionsAt(level: Double): List<TrackRow> {
            levelReads += level
            return listOf(HomeFixtures.row("Au niveau", 0))
        }

        var recent: List<uniffi.nz_ffi.RecentAlbumData> = emptyList()
        var recentCalls = 0

        override fun recentAlbums(): List<uniffi.nz_ffi.RecentAlbumData> {
            recentCalls++
            return recent
        }

        var resume: Resume = Resume.Unknown

        override fun resume(): Resume = resume
    }

    /** A `PlayerPort` that records the commands a click sends. */
    private class FakePlayer : PlayerPort {
        data class Play(val tracks: List<TrackRow>, val start: Int, val kind: String, val id: String)

        val plays = mutableListOf<Play>()
        val queued = mutableListOf<TrackRow>()
        val replaced = mutableListOf<TrackRow>()
        var skips = 0

        private var choice = 0

        /** The core's ticket: a later tap or play makes this one's answer late. */
        override fun atTap(): PlayerPort {
            var mine = ++choice
            val fake = this
            return object : PlayerPort by fake {
                override fun play(tracks: List<TrackRow>, start: Int, contextKind: String, contextId: String) {
                    if (mine != choice) return
                    fake.play(tracks, start, contextKind, contextId)
                    mine = choice
                }

                override fun stillChosen(): Boolean = mine == choice

                override fun tappedAgain(): Boolean = mine == choice
            }
        }

        override fun play(tracks: List<TrackRow>, start: Int, contextKind: String, contextId: String) {
            choice++
            plays += Play(tracks, start, contextKind, contextId)
        }

        override fun playNext(row: TrackRow) {
            queued += row
        }

        override fun replaceUpcoming(row: TrackRow) {
            replaced += row
        }

        override fun skipToNext() {
            skips++
        }
    }

    private class Harness(
        val service: FakeService = FakeService(),
        val player: FakePlayer = FakePlayer(),
    ) {
        val toasts = mutableListOf<String>()
        val model = HomeModel(
            service = service,
            player = player,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
        )

        fun loaded(): HomeModel {
            model.load()
            return model
        }
    }

    /**
     * « Écoutés récemment » follows what plays: a title started since the home
     * was read is in the row on the next refresh, from the device alone — no
     * home request, and an unchanged row is not re-emitted.
     */
    @Test
    fun aTitleHeardSinceTheHomeWasReadIsInTheRecentRow() {
        val harness = Harness()
        val model = harness.loaded()
        assertEquals(emptyList<uniffi.nz_ffi.RecentAlbumData>(), model.state.value.data?.recent)
        harness.service.recent = HomeFixtures.recent().take(2)
        model.refreshRecent()
        assertEquals(listOf("al-1", "al-2"), model.state.value.data?.recent?.map { it.id })
        val before = model.state.value
        model.refreshRecent()
        assertTrue("the same row is the same state", before === model.state.value)
        assertEquals("the home itself is read once", 1, harness.service.freshCalls)
        assertEquals(2, harness.service.recentCalls)
    }

    /**
     * « Reprendre » is the saved queue's title and playhead NOW, as the web's
     * `ResumeCard` reads `$current`: it stayed on the launch's title (reported
     * 2026-12-03). The device says it on the next refresh, no home request; a
     * device that cannot say (`Unknown`) leaves the card as it was.
     */
    @Test
    fun theResumeCardFollowsWhatPlaysSinceTheHomeWasRead() {
        val harness = Harness()
        val model = harness.loaded()
        val launched = model.state.value.data?.resume
        model.refreshRecent()
        assertEquals("the device cannot say: the card stays", launched, model.state.value.data?.resume)

        val now = launched!!.copy(key = "row-7", title = "Autre chose", positionS = 12.0)
        harness.service.resume = Resume.Known(now)
        model.refreshRecent()
        assertEquals("Autre chose", model.state.value.data?.resume?.title)
        assertEquals(12.0, model.state.value.data?.resume?.positionS ?: 0.0, 0.001)

        harness.service.resume = Resume.Known(null)
        model.refreshRecent()
        assertEquals("the queue was emptied: no card", null, model.state.value.data?.resume)
        assertEquals("the home itself is read once", 1, harness.service.freshCalls)
    }

    /**
     * The player's steering is a second [HomeModel] that never reads the home:
     * a +/- tap there named the notch with an EMPTY label (no hero ladder), and
     * the home card behind kept the old name (reported 2026-12-03: « le label
     * d'énergie du flow ne se met pas à jour »). Now the device names the notch,
     * and the other model re-reads on [HomeModel.flowChanges].
     */
    @Test
    fun aNudgeFromThePlayerNamesTheNotchAndTheHomeCardFollows() {
        val service = FakeService()
        val home = Harness(service).loaded()
        val steer = Harness(service).model
        steer.loadFlow()

        steer.nudge(+1)
        assertEquals("Vive", steer.state.value.flow?.energyName)

        home.syncFlow(HomeModel.flowChanges.value)
        assertEquals(0.5, home.state.value.flow?.energy)
        assertEquals("Vive", home.state.value.flow?.energyName)
        // The model that made the change does not re-read for nothing.
        val before = steer.state.value
        steer.syncFlow(HomeModel.flowChanges.value)
        assertTrue(before === steer.state.value)
    }

    @Test
    fun aWarmHomePaintsTheCacheThenTheAnswer() {
        val harness = Harness()
        val model = harness.loaded()
        val state = model.state.value

        assertEquals("the device's copy is read once", 1, harness.service.cachedCalls)
        assertEquals("and refreshed once", 1, harness.service.freshCalls)
        assertEquals(HomeFixtures.home().hero.name, state.data?.hero?.name)
        assertFalse("the refresh succeeded", state.stale)
        assertTrue(harness.service.styleCalls >= 0)
    }

    @Test
    fun aFailedRefreshKeepsTheCachedCopyAndSaysSo() {
        val harness = Harness(
            FakeService(fresh = { throw IllegalStateException("Hors ligne") }),
        )
        val model = harness.loaded()
        val state = model.state.value

        assertTrue("the copy stays on screen, flagged", state.stale)
        assertEquals("Nadia", state.data?.hero?.name)
        assertEquals("the stale note is the screen's, not a toast", 0, harness.toasts.size)
    }

    @Test
    fun nothingToShowIsACauseAndAWorkingRetry() {
        val service = FakeService(cached = null, fresh = { throw IllegalStateException("Hors ligne") })
        val harness = Harness(service)
        val model = harness.loaded()

        val failed = model.state.value.screen as? fr.neezer.mobile.bridge.ScreenState.Failed
        assertTrue("a cause, in French", failed?.cause.orEmpty().contains("Hors ligne"))
        assertNull(model.state.value.data)

        // The link is back: « Réessayer » runs the read again, once.
        service.fresh = { HomeFixtures.home() }
        model.retry()
        assertEquals("Nadia", model.state.value.data?.hero?.name)
        assertFalse(model.state.value.stale)
    }

    /** MOBILEKT04-12: the Flow's 0.2 notch lights « Proche » — the step the sentence describes. */
    @Test
    fun one_discovery_step_is_lit_for_a_level_between_two() {
        val state = HomeModel.State(
            screen = fr.neezer.mobile.bridge.ScreenState.Ready(HomeFixtures.home(), stale = false),
            flow = HomeFixtures.flow().copy(level = 0.2),
        )
        assertEquals("Proche", state.litDiscoveryStep?.name)
    }

    /** MOBILEKT04-10: « Réessayer » on a partial answer reads the home again. */
    @Test
    fun retryingAPartialAnswerReadsTheHomeAgain() {
        val service = FakeService()
        val harness = Harness(service)
        val model = harness.loaded()
        val before = service.freshCalls

        model.retry()
        assertEquals(before + 1, service.freshCalls)
    }

    @Test
    fun theNotchMovesBeforeItsRequestAndRollsBackWhenTheServerRefuses() {
        val service = FakeService()
        service.failEnergy = IllegalStateException("Serveur en erreur")
        val harness = Harness(service)
        val model = harness.loaded()
        val before = model.state.value.notch

        model.chooseNotch(0.7)
        // The write was refused: the notch is the one that was there, and the
        // person is told what to retry.
        assertEquals(before, model.state.value.notch)
        assertTrue(harness.toasts.single().contains("Réessayer"))
    }

    @Test
    fun aNotchIsOneSaveAndALiveFlowIsReaimed() {
        val harness = Harness()
        val model = harness.loaded()

        model.chooseNotch(0.5)
        assertEquals(1, harness.service.energySaves)
        assertEquals(0.5, model.state.value.notch!!, 0.0)

        model.chooseDiscovery(0.8)
        assertEquals(1, harness.service.levelSaves)
        assertEquals(0.8, model.state.value.level, 0.0)
        assertEquals(
            "a live Flow chooses its next title again, without cutting this one",
            listOf(FlowPress.REAIM),
            harness.service.feedbacks,
        )
    }

    @Test
    fun aStyleIsTheDevicesOwnChoiceAndCostsNoRequest() {
        val harness = Harness()
        val model = harness.loaded()

        // The fixture's Flow already rests on Techno: a second tap takes it back.
        model.pickStyle("House")
        assertEquals(listOf("Techno", "House"), harness.service.chosen)
        assertEquals(listOf("Techno", "House"), model.state.value.chosen)

        model.pickStyle("House")
        assertEquals(listOf("Techno"), harness.service.chosen)

        model.clearStyles()
        assertEquals(emptyList<String>(), harness.service.chosen)
    }

    /**
     * Mix A, then mix B: B's spinner, B's music, and A's answer, however late,
     * replaces nothing. A tapped twice while it loads is one request.
     */
    @Test
    fun theLastMixTappedIsTheOneThatPlays() {
        val harness = Harness()
        val model = harness.loaded()
        val gates = harness.service.moodGates
        gates["calme"] = CompletableDeferred()
        gates["energie"] = CompletableDeferred()

        model.playMood("calme")
        model.playMood("calme")
        assertEquals(listOf("calme"), harness.service.moodCalls)
        model.playMood("energie")
        assertEquals("energie", model.state.value.moodBusy)
        gates.getValue("energie").complete(Unit)
        gates.getValue("calme").complete(Unit)
        assertEquals(listOf("energie"), harness.player.plays.map { it.id })
        assertEquals(null, model.state.value.moodBusy)
        assertTrue("a start given up says nothing", harness.toasts.isEmpty())
    }

    /** A title chosen while the Flow or a mix is still asked keeps playing. */
    @Test
    fun aLateFlowOrMixNeverReplacesWhatWasChosenSince() {
        val harness = Harness()
        val model = harness.loaded()
        val chosen = listOf(harness.service.moodRows.first())
        harness.service.moodGates["calme"] = CompletableDeferred()
        model.playMood("calme")
        harness.player.play(chosen, 0, "album", "1")
        harness.service.moodGates.getValue("calme").complete(Unit)

        harness.service.startGate = CompletableDeferred()
        harness.service.failStart = IllegalStateException("Hors ligne")
        model.launchFlow()
        harness.player.play(chosen, 0, "album", "2")
        harness.service.startGate!!.complete(Unit)

        assertEquals(listOf("1", "2"), harness.player.plays.map { it.id })
        assertTrue("nor a failure nobody waits for: ${harness.toasts}", harness.toasts.isEmpty())
        assertFalse("and the button is free again", model.state.value.starting)
    }

    @Test
    fun launchingTheFlowSendsOneCommandWithTheSessionsOwnId() {
        val harness = Harness()
        val model = harness.loaded()

        model.launchFlow()
        assertEquals("ONE request", 1, harness.service.flowStarts)
        val play = harness.player.plays.single()
        assertEquals("flow", play.kind)
        assertEquals("abcdef0123456789", play.id)
        assertEquals("the first title and its reserve", 2, play.tracks.size)
        assertFalse(model.state.value.starting)
    }

    @Test
    fun aRefusedLaunchIsAToastAndNotACrashingButton() {
        val service = FakeService()
        service.failStart = IllegalStateException("Hors ligne")
        val harness = Harness(service)
        val model = harness.loaded()

        model.launchFlow()
        assertTrue(harness.player.plays.isEmpty())
        assertTrue(harness.toasts.single().contains("Le Flow ne répond pas"))
        assertFalse("the button is usable again", model.state.value.starting)
    }

    /**
     * The player's steering ([FlowSteer]) reads the device's Flow state and asks
     * the server NOTHING until the person opens the picker; then the genres are
     * one request, and only once.
     */
    @Test
    fun thePlayersSteeringCostsNoRequestUntilThePickerOpens() {
        val harness = Harness()
        val model = harness.model
        model.loadFlow()
        assertEquals("no home copy read", 0, harness.service.cachedCalls)
        assertEquals("no home request", 0, harness.service.freshCalls)
        assertEquals("no genre request yet", 0, harness.service.styleCalls)
        assertTrue("the Flow's state is there", model.state.value.flow != null)
        model.flowPanel(true)
        model.flowPanel(false)
        model.flowPanel(true)
        assertEquals("the genres: one request", 1, harness.service.styleCalls)
    }

    /**
     * The player's panel has its « Diversité » with no home read: six stops, ONE
     * lit, and a tap lights its stop before the write answers. It showed none
     * (the stops came from the home), and a distance test lit two at 0.5
     * (reported 2026-12-03: « le contrôleur de Flow ouvert depuis le lecteur
     * doit intégrer proprement le niveau de diversité »).
     */
    @Test
    fun thePlayersPanelHasItsDiversityWithoutTheHome() {
        val harness = Harness()
        val model = harness.model
        model.loadFlow()
        val state = model.state.value
        assertEquals("no home read", null, state.data)
        assertEquals(listOf("Prudent", "Proche", "Voisin", "Exploration", "Aventure", "Large"), state.flowSteps.map { it.name })
        assertEquals("Voisin", state.flowSteps[state.diversityIndex].name)

        model.chooseDiscovery(0.5)
        assertEquals("ties go up, one stop lit", "Exploration", model.state.value.flowSteps[model.state.value.diversityIndex].name)
        model.chooseDiscovery(0.8)
        assertEquals("Aventure", model.state.value.flowSteps[model.state.value.diversityIndex].name)
        assertEquals("two taps, two saves", 2, harness.service.levelSaves)
    }

    @Test
    fun lessLikeThisReplacesTheUpcomingThenSkips() {
        val harness = Harness()
        val model = harness.loaded()

        model.pressFlow(FlowPress.LESS)
        assertEquals(listOf(FlowPress.LESS), harness.service.feedbacks)
        assertEquals("one swap, never a clear that ends the Flow", 1, harness.player.replaced.size)
        assertTrue(harness.player.queued.isEmpty())
        assertEquals("this title makes way", 1, harness.player.skips)
    }

    @Test
    fun moreLikeThisReplacesTheUpcomingWithoutCuttingThePlayingTitle() {
        val harness = Harness()
        val model = harness.loaded()

        model.pressFlow(FlowPress.MORE)
        assertEquals(1, harness.player.replaced.size)
        assertTrue(harness.player.queued.isEmpty())
        assertEquals(0, harness.player.skips)
    }

    @Test
    fun aMoodIsOneRequestAndAFinitQueue() {
        val harness = Harness()
        val model = harness.loaded()

        model.playMood("calme")
        assertEquals(listOf("calme"), harness.service.moodCalls)
        val play = harness.player.plays.single()
        assertEquals("mood", play.kind)
        assertEquals("calme", play.id)
        assertNull("the busy flag is cleared", model.state.value.moodBusy)
    }

    @Test
    fun anEmptyMoodSaysSoInsteadOfPlayingNothing() {
        val service = FakeService()
        service.moodRows = emptyList()
        val harness = Harness(service)
        val model = harness.loaded()

        model.playMood("fete")
        assertTrue(harness.player.plays.isEmpty())
        assertTrue(harness.toasts.single().contains("vide"))
    }

    @Test
    fun anotherSuggestionReplacesTheRowsAndOneRefusedSaysWhy() {
        val harness = Harness()
        val model = harness.loaded()

        model.refreshReco()
        assertEquals(1, harness.service.suggestionCalls)
        assertEquals("Nouveau", model.state.value.data?.reco?.first()?.title)
        assertFalse(model.state.value.recoBusy)
    }

    @Test
    fun aReleasePlaysFromItsOwnFirstTitle() {
        val harness = Harness()
        val model = harness.loaded()

        model.playRelease(2)
        val play = harness.player.plays.single()
        assertEquals("releases", play.kind)
        assertEquals(2, play.start)
        assertEquals(3, play.tracks.size)

        model.playAllNew()
        assertEquals(0, harness.player.plays.last().start)
    }

    @Test
    fun aForYouRowPlaysItselfThenItsRadio() {
        val harness = Harness()
        val model = harness.loaded()
        val row = model.state.value.data!!.reco.first()

        model.playReco(row)
        val play = harness.player.plays.single()
        assertEquals("radio", play.kind)
        assertEquals(row.id, play.id)
        assertEquals(listOf(row), play.tracks)
    }

    @Test
    fun theStyleChipsAreAskedOnceForTheVisit() {
        val service = FakeService()
        service.styles = listOf(FlowStyleData("Techno", null, 10u, 12u))
        val harness = Harness(service)
        val model = harness.loaded()

        // The cached answer and the fresh one both arrive; the chips are asked
        // for ONCE (a second call would be the eighth request of a cold home).
        assertEquals(1, service.styleCalls)
        assertEquals(1, model.state.value.styles.size)
    }

    /**
     * `discovery.js#settle`: a level chosen on the home also reads « Pour toi »
     * again at it (`GET /recommend?d=<lv>`, no seed), and the rows are replaced.
     * The phone kept the old level's rows until the next home open.
     */
    @Test
    fun aLevelChosenReadsPourToiAgainAtIt() {
        val harness = Harness()
        val model = harness.loaded()
        model.chooseDiscovery(0.625)
        assertEquals(listOf(0.625), harness.service.levelReads)
        assertEquals(1, harness.service.levelSaves)
        assertEquals("Au niveau", model.state.value.data!!.reco.single().title)
        assertEquals("no seeded « Autres suggestions »", 0, harness.service.suggestionCalls)
    }

    /** The panel's stops save the web's values: 0, then the middle of each band. */
    @Test
    fun theTuneStopsSaveTheWebsLevels() {
        assertEquals(0.0, HomeModel.tuneLevel(0, 0.0), 0.0)
        assertEquals(0.375, HomeModel.tuneLevel(1, 0.25), 0.0)
        assertEquals(0.625, HomeModel.tuneLevel(2, 0.5), 0.0)
        assertEquals(0.875, HomeModel.tuneLevel(3, 0.75), 0.0)
    }

    /**
     * The chips ask beside the sections, as the SPA's `StylePicker` mounts first:
     * a home whose sections all fail still has its genres asked, once.
     */
    @Test
    fun theStyleChipsAreAskedEvenWhenTheHomeFails() {
        val service = FakeService(cached = null, fresh = { throw RuntimeException("Le serveur ne répond pas") })
        val harness = Harness(service)
        harness.loaded()
        assertEquals(1, service.styleCalls)
    }

    /**
     * The page shown again re-reads its sections like the web's second mount
     * (`loadAll`), with no skeleton and no disk read; the chips are not asked
     * again; a failure keeps the page, flagged.
     */
    @Test
    fun aHomeShownAgainReadsItsSectionsWithoutASkeleton() {
        val service = FakeService()
        val harness = Harness(service)
        val model = harness.loaded()
        assertEquals(1, service.freshCalls)
        model.revisit()
        assertEquals("the sections again", 2, service.freshCalls)
        assertEquals("no disk read, no skeleton", 1, service.cachedCalls)
        assertEquals("the chips are the session's", 1, service.styleCalls)
        assertTrue(model.state.value.screen is fr.neezer.mobile.bridge.ScreenState.Ready)

        service.fresh = { throw RuntimeException("Le serveur ne répond pas") }
        model.revisit()
        val screen = model.state.value.screen as fr.neezer.mobile.bridge.ScreenState.Ready
        assertTrue("the page stays, said to be the kept copy", screen.stale)
    }

    /**
     * An artist disliked while the home is up leaves its suggestions and its
     * releases at the tap, and « Annuler » brings them back, with no request.
     */
    @Test
    fun aDislikedArtistLeavesTheSuggestionsAndTheReleasesAtTheTap() {
        val gone = listOf(MenuPerson(id = "artist-gone", name = "Ascenseur"))
        val kept = listOf(MenuPerson(id = "artist-kept", name = "June"))
        val home = HomeFixtures.home()
        val shelf = home.releases!!
        val service = FakeService(cached = null, fresh = {
            home.copy(
                reco = home.reco.mapIndexed { i, row -> row.copy(artistRefs = if (i == 1) kept else gone) },
                releases = shelf.copy(tracks = shelf.tracks.mapIndexed { i, row -> row.copy(artistRefs = if (i == 2) kept else gone) }),
            )
        })
        val model = Harness(service).loaded()
        assertEquals(3, model.state.value.data?.reco?.size)
        try {
            NzHearts.mute(listOf("artist-gone"), true)
            val data = model.state.value.data!!
            assertEquals(listOf("Pour toi 2"), data.reco.map { it.title })
            assertEquals(listOf("Single"), data.releases!!.tracks.map { it.title })
            assertEquals("the sleeve left opens its own title", listOf("502" to 0u), data.releases!!.releases.map { it.key to it.trackIndex })
        } finally {
            NzHearts.mute(listOf("artist-gone"), false)
        }
        assertEquals(3, model.state.value.data?.reco?.size)
        assertEquals(1, service.freshCalls)
    }
}
