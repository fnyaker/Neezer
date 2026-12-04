package fr.neezer.mobile.feature.discovery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.StationRowData
import kotlin.coroutines.CoroutineContext

/**
 * Audit 13: Explorer's discovery sheet on a SLOW link — one request at a time,
 * every answer checked against the (style, level) that asked, and a late answer
 * that never overwrites what the sheet says now. Audit 17: the kept station list
 * is read on `io`.
 *
 * The requests are HELD (one gate per request, completed by the test): the
 * "slow link" is an event the test releases, never a clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ExplorerPollTest {

    /** A discovery service whose POST and GETs answer only when the test says so. */
    private class SlowExplorer(
        val inner: FakeDiscoveryService = FakeDiscoveryService(),
    ) : DiscoveryService by inner {
        val asked = mutableListOf<String>()
        // `removeAt(0)`, never `removeFirst()` (the JDK 21 / 17 trap, `DiscoveryFakes`).
        val held = mutableListOf<CompletableDeferred<DiscoverResult>>()
        var inFlight = 0
        var maxInFlight = 0

        override suspend fun explorerDiscover(style: String, level: Int): DiscoverResult = hold("POST $style|$level")

        override suspend fun explorerPoll(style: String, level: Int): DiscoverResult = hold("GET $style|$level")

        private suspend fun hold(what: String): DiscoverResult {
            asked += what
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            val gate = CompletableDeferred<DiscoverResult>()
            held.add(gate)
            try {
                return gate.await()
            } finally {
                inFlight--
            }
        }

        /** The oldest request still waiting answers [answer]. */
        fun answer(answer: DiscoverResult) {
            while (held.isNotEmpty()) {
                val gate = held.removeAt(0)
                if (gate.isActive) {
                    gate.complete(answer)
                    return
                }
            }
            throw AssertionError("no request in flight")
        }

        /** Every request still waiting answers [answer] (the link catching up). */
        fun answerAll(answer: DiscoverResult) {
            while (held.isNotEmpty()) {
                val gate = held.removeAt(0)
                if (gate.isActive) gate.complete(answer)
            }
        }
    }

    private fun TestScope.model(service: DiscoveryService): ExplorerModel = ExplorerModel(
        service = service,
        player = FakePlayPort(),
        // Unconfined both ways (see `ExplorerModelTest`): a released gate resumes
        // its request inline, so every assertion follows an EVENT.
        scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + UnconfinedTestDispatcher(testScheduler)),
        io = Dispatchers.Unconfined,
        toast = {},
    )

    private val techno = DiscoveryFixtures.explorerStyles().tiles[0]
    private val house = DiscoveryFixtures.explorerStyles().tiles[1]

    /**
     * The screen's 2 s beat fires while the POST, then a GET, are still on the
     * wire: nothing is sent behind them. Measured on the old code: 1 POST + 5
     * GETs for these five beats, 5 GETs in flight at once; here 1 POST + 1 GET,
     * never more than 1 request in flight.
     */
    @Test
    fun aSlowLinkNeverStacksPolls() = runTest {
        val service = SlowExplorer()
        val model = model(service)
        model.chooseStyle(techno)
        model.discover()
        assertEquals(listOf("POST Techno|3"), service.asked)

        // The beat, while the POST has not answered.
        model.poll()
        assertEquals("no GET behind the POST", listOf("POST Techno|3"), service.asked)

        service.answer(DiscoveryFixtures.discover("pending"))
        model.poll()
        // The beat again, three times, while that GET is still on the wire.
        repeat(3) { model.poll() }
        assertEquals(listOf("POST Techno|3", "GET Techno|3"), service.asked)
        assertEquals(1, service.maxInFlight)
        assertEquals(1, model.state.value.polls)

        service.answer(DiscoveryFixtures.discover("ready"))
        assertEquals(ExplorerModel.Phase.Ready, model.state.value.phase)
        assertEquals(2, model.state.value.playlists.size)
    }

    /**
     * A poll for Techno answering once the sheet moved to House neither paints
     * House's sheet nor is remembered under House. Measured on the old code:
     * House opened on Techno's 2 playlists, phase Ready, and reopened on them.
     */
    @Test
    fun anAnswerForAnotherStyleNeverPaints() = runTest {
        val service = SlowExplorer()
        val model = model(service)
        model.chooseStyle(techno)
        model.discover()
        service.answer(DiscoveryFixtures.discover("pending"))
        model.poll()
        assertEquals("GET Techno|3", service.asked.last())

        model.close()
        model.chooseStyle(house)
        service.answerAll(DiscoveryFixtures.discover("ready"))
        assertEquals(ExplorerModel.Phase.Idle, model.state.value.phase)
        assertTrue(model.state.value.playlists.isEmpty())

        model.close()
        model.chooseStyle(house)
        assertEquals("nothing was kept under House", ExplorerModel.Phase.Idle, model.state.value.phase)
        assertTrue(model.state.value.playlists.isEmpty())
    }

    /**
     * Another notch while level 3's POST is on the wire: its answer is level 3's,
     * never painted on (nor kept under) level 4. Measured on the old code: level
     * 4 showed level 3's 2 playlists, and kept them.
     */
    @Test
    fun anAnswerForAnotherLevelNeverPaints() = runTest {
        val service = SlowExplorer()
        val model = model(service)
        model.chooseStyle(techno)
        model.discover()
        model.setLevel(4)
        service.answerAll(DiscoveryFixtures.discover("ready"))
        assertEquals(4, model.state.value.level)
        assertEquals(ExplorerModel.Phase.Idle, model.state.value.phase)
        assertTrue(model.state.value.playlists.isEmpty())

        model.setLevel(3)
        model.setLevel(4)
        assertEquals("nothing was kept under level 4", ExplorerModel.Phase.Idle, model.state.value.phase)
    }

    /**
     * The beat keeps firing every 2 s while each GET takes three beats to
     * answer, until « prend plus de temps que prévu ». Whatever was still on the
     * wire then never turns that error back into a panel. Measured on the old
     * code: the error was reached after 61 beats with 40 GETs still in flight,
     * and the first late answer painted Ready over it; here 60 GETs (one per
     * answer, never two at once) and the error stays.
     */
    @Test
    fun aLateAnswerNeverOverwritesTheError() = runTest {
        val service = SlowExplorer()
        val model = model(service)
        model.chooseStyle(techno)
        model.discover()
        service.answer(DiscoveryFixtures.discover("pending"))

        var beats = 0
        while (model.state.value.phase == ExplorerModel.Phase.Pending && beats < 1_000) {
            model.poll()
            beats++
            if (beats % 3 == 0 && service.inFlight > 0) service.answer(DiscoveryFixtures.discover("pending"))
        }
        assertEquals(ExplorerModel.Phase.Error, model.state.value.phase)
        assertEquals(1, service.maxInFlight)
        assertEquals(60, service.asked.count { it.startsWith("GET") })

        service.answerAll(DiscoveryFixtures.discover("ready"))
        assertEquals(ExplorerModel.Phase.Error, model.state.value.phase)
        assertEquals(
            "La découverte prend plus de temps que prévu. Réessayez dans un moment.",
            model.state.value.cause,
        )
    }

    /** An `io` that knows whether a call runs inside it. */
    private class IoProbe(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(context, Runnable {
                inside.set(true)
                try {
                    block.run()
                } finally {
                    inside.set(false)
                }
            })
        }

        companion object {
            val inside: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
        }
    }

    /** Counts the kept-copy reads made outside `io` (on the caller's, i.e. main, thread). */
    private class ProbedReads(
        val inner: FakeDiscoveryService = FakeDiscoveryService(),
    ) : DiscoveryService by inner {
        var offIo = 0
        var onIo = 0

        private fun note() {
            if (IoProbe.inside.get()) onIo++ else offIo++
        }

        override fun cachedStationStyles(): List<StationRowData>? {
            note()
            return inner.cachedStationStyles()
        }

        override fun cachedRecap(year: Int): RecapDeck? {
            note()
            return inner.cachedRecap(year)
        }
    }

    /**
     * Audit 17 (`ExplorerModel:395`): « Toutes les stations » reads its kept copy
     * on `io`. Measured on the old code: 1 read on the caller's thread, 0 on io.
     */
    @Test
    fun theKeptStationsAreReadOnIo() = runTest {
        val service = ProbedReads()
        val model = ExplorerModel(
            service = service,
            player = FakePlayPort(),
            scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + UnconfinedTestDispatcher(testScheduler)),
            io = IoProbe(StandardTestDispatcher(testScheduler)),
            toast = {},
        )
        model.openStations()
        assertEquals("no disk read on the caller's thread", 0, service.offIo)
        advanceUntilIdle()
        assertEquals(0, service.offIo)
        assertEquals(1, service.onIo)
        assertEquals(1, service.inner.stationStyleReads)
        assertEquals(3, model.state.value.shownStations.size)
    }

    /**
     * Audit 17 (`RecapModel:143`): the kept deck is read on `io`, and still
     * paints before the network answers. Measured on the old code: 1 read on the
     * caller's thread, 0 on io.
     */
    @Test
    fun theKeptRecapIsReadOnIo() = runTest {
        val service = ProbedReads(FakeDiscoveryService(cachedDeck = mapOf(2026 to DiscoveryFixtures.recapDeck())))
        val model = RecapModel(
            service = service,
            player = FakePlayPort(),
            scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + UnconfinedTestDispatcher(testScheduler)),
            io = IoProbe(StandardTestDispatcher(testScheduler)),
            toast = {},
        )
        model.open(2026)
        assertEquals("no read on the caller's thread", 0, service.offIo)
        assertEquals("the chip answers at once", 2026, model.state.value.activeYear)
        assertTrue(model.state.value.loading)
        advanceUntilIdle()
        assertEquals(0, service.offIo)
        assertEquals(1, service.onIo)
        assertEquals(2026, model.state.value.data?.year)
        assertEquals(1, service.inner.deckReads)
    }
}
