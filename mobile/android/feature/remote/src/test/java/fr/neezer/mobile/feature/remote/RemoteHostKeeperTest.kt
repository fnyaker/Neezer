package fr.neezer.mobile.feature.remote

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lent player's process half (reported 2026-12-05: after a minute of pause
 * behind the navigation app, the friend's remote read « Lecteur hors ligne », and
 * only opening the app brought it back). Counts, not times: how many times the
 * server is asked for each event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteHostKeeperTest {
    private val dispatcher = StandardTestDispatcher()
    private var now = 1_000_000L

    private fun keeper(service: FakeRemoteService, lentBefore: Boolean, scope: kotlinx.coroutines.CoroutineScope) =
        RemoteHostKeeper(service, scope, lentBefore = { lentBefore }, clock = { now })

    /** A phone nobody ever drove: a process start and ten networks cost nothing. */
    @Test
    fun `a device never lent asks nothing`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val keeper = keeper(service, lentBefore = false, scope = backgroundScope)
        keeper.start()
        repeat(10) {
            keeper.networkAvailable()
            now += RemoteHostKeeper.RETRY_MS
        }
        runCurrent()
        assertEquals(0, keeper.asked)
        assertEquals("not even a bind or a listener", 0, service.liveListeners)
        assertFalse(keeper.lent.value)
    }

    /**
     * A process restarted with no screen (the car overlay's sticky restart): the
     * start alone binds and asks once, and the lent state follows Rust's pushes.
     * Before, nothing asked until the app was opened.
     */
    @Test
    fun `a process start answers again without any screen`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.hosting = true
        val keeper = keeper(service, lentBefore = true, scope = backgroundScope)
        keeper.start()
        assertEquals("one question at the start", 1, keeper.asked)
        assertEquals("one listener", 1, service.liveListeners)

        service.push(FakeRemoteService.statusOf(role = "controlled", who = "Contrôlé par Léa"))
        assertTrue(keeper.lent.value)
        service.push(FakeRemoteService.statusOf())
        assertFalse(keeper.lent.value)
    }

    /**
     * A start on a dead mobile link was a dead end: the host asks once, offline,
     * and gives up. The next network asks again — once per 30 s however much the
     * link flaps, and never while the loops already answer.
     */
    @Test
    fun `a network back asks again, bounded`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.hosting = true
        val keeper = keeper(service, lentBefore = true, scope = backgroundScope)
        keeper.start()

        // The platform's immediate onAvailable, right after the start.
        keeper.networkAvailable()
        runCurrent()
        assertEquals("no second question for the same network", 1, keeper.asked)

        // A tunnel: the link flaps ten times in 20 s, then comes back for good.
        now += RemoteHostKeeper.RETRY_MS
        repeat(10) {
            keeper.networkAvailable()
            now += 2_000
            runCurrent()
        }
        assertEquals("one question for ten flaps", 2, keeper.asked)
        assertEquals(1, service.calls.count { it == "resumeHost" })

        // Answering: a network event costs nothing at all.
        service.push(FakeRemoteService.statusOf(role = "controlled", who = "Contrôlé par Léa"))
        now += 10 * RemoteHostKeeper.RETRY_MS
        repeat(5) { keeper.networkAvailable() }
        runCurrent()
        assertEquals(2, keeper.asked)
    }
}
