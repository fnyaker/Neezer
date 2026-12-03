package fr.neezer.mobile.feature.party

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.PartyPhase
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Audit finding 16, on the JVM: the listener a party screen leaves in Rust, the
 * door that must know a party is running without its sheet, and the state a
 * push from Rust's thread must never write back over a tap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PartyListenerTest {
    private class NoShare : PartyShare {
        override fun copy(text: String) = true

        override fun share(title: String, text: String, url: String) = true
    }

    /**
     * The door tints from the party Rust already holds — started from another
     * screen, or resumed — with the sheet CLOSED. Before, `subscribe` and the
     * state read only ran in `open()`, so the door stayed grey until tapped.
     * Two doors drawn cost ONE launch resume between them (rule 3).
     */
    @Test
    fun `the door knows a party is running without opening the sheet`() = runTest {
        val service = FakePartyService(resumeLink = "https://neezer.lan/party/p1")
        service.stateNow = hostState()
        val door = PartyModel(service, this, NoShare(), errorText = ::testErrorText)
        door.probe()
        advanceUntilIdle()
        assertTrue("tinted from the first draw", door.state.value.hosting)
        assertFalse("and the sheet stayed closed", door.state.value.open)

        val again = PartyModel(service, this, NoShare(), errorText = ::testErrorText)
        again.probe()
        advanceUntilIdle()
        assertTrue(again.state.value.hosting)
        assertEquals("2 doors drawn, 1 resume request for the process", 1, service.resumes)

        // A party started elsewhere later reaches a door that was never opened.
        val fresh = FakePartyService()
        val idle = PartyModel(fresh, this, NoShare(), errorText = ::testErrorText)
        idle.probe()
        advanceUntilIdle()
        assertFalse(idle.state.value.hosting)
        fresh.push(hostState(link = "https://neezer.lan/party/zz"))
        assertTrue(idle.state.value.hosting)
        idle.dispose()
        door.dispose()
        again.dispose()
    }

    /**
     * 100 doors drawn and gone (the player sheet opened 100 times) leave 0
     * listeners: each model's listener leaves Rust with it. The old model had no
     * way out — it ended at 100, each holding a dead model.
     */
    @Test
    fun `a hundred doors drawn and gone leave no listener`() = runTest {
        val service = FakePartyService()
        var peak = 0
        repeat(100) {
            val door = PartyModel(service, this, NoShare(), errorText = ::testErrorText)
            door.probe()
            door.open()
            advanceUntilIdle()
            peak = maxOf(peak, service.liveListeners)
            door.dispose()
        }
        assertEquals("100 doors, 0 listeners left", 0, service.liveListeners)
        assertEquals("one listener per live door, never more", 1, peak)
    }

    /**
     * The guest screen's `close()` really removes its listener (it used to
     * cancel a job that had already finished), and coming back listens again
     * and catches up: a party that ended while the screen was away says so.
     */
    @Test
    fun `the guest screen leaves and comes back without leaking or going deaf`() = runTest {
        val service = FakePartyService()
        val guest = PartyGuestModel(service, this, id = "p1", trimDebounceMs = 0, errorText = ::testErrorText)
        guest.load()
        advanceUntilIdle()
        guest.join()
        advanceUntilIdle()
        assertEquals(1, service.liveListeners)

        repeat(50) {
            guest.close()
            assertEquals("a paused screen holds no listener", 0, service.liveListeners)
            guest.resume()
        }
        assertEquals("50 pause/resume cycles, still one listener", 1, service.liveListeners)

        guest.close()
        service.push(partyState(phase = PartyPhase.ENDED))
        assertEquals("nothing reached it while away", PartyPhase.LIVE, guest.state.value.phase)
        guest.resume()
        assertEquals("caught up on the way back", PartyPhase.ENDED, guest.state.value.phase)
        guest.close()
        assertEquals(0, service.liveListeners)
    }

    /**
     * **A push from Rust's thread never writes back over a tap.** One thread
     * pushes states as fast as it can (Rust's pulse); Main arms and disarms
     * « Terminer » 2 000 times, and after each tap waits for two more pushes
     * then checks the tap is still there. With `_state.value = _state.value.copy`
     * on both sides, a push that read before the tap and wrote after it put
     * `confirmEnd` back — lost within the first rounds when run against the old
     * model; with `update` (a compare-and-set) 0 of 2 000 taps are lost.
     */
    @Test
    fun `a push from a background thread never loses a tap`() {
        val service = FakePartyService()
        service.stateNow = hostState()
        val door = PartyModel(service, TestScope(), NoShare(), errorText = ::testErrorText)
        door.probe()
        val lost = racePushes(service) { round ->
            if (round % 2 == 0) door.end() else door.dismissConfirm()
            val expected = round % 2 == 0
            val check: () -> Boolean = { door.state.value.confirmEnd == expected }
            check
        }
        assertEquals("taps lost to a racing push, of 2 000", 0, lost)
        assertTrue("the pushes landed too", door.state.value.hosting)
        door.dispose()
    }

    /** The same race on the guest's live view: the *Décalage* card's toggle. */
    @Test
    fun `a push from a background thread never loses a guest tap`() = runTest {
        val service = FakePartyService()
        val guest = PartyGuestModel(service, this, id = "p1", trimDebounceMs = 0, errorText = ::testErrorText)
        guest.load()
        advanceUntilIdle()
        guest.join()
        advanceUntilIdle()
        val lost = racePushes(service) { round ->
            guest.toggleTrim()
            val expected = round % 2 == 0
            val check: () -> Boolean = { guest.state.value.showTrim == expected }
            check
        }
        assertEquals("taps lost to a racing push, of 2 000", 0, lost)
        guest.close()
    }

    /**
     * Runs [ROUNDS] taps on this thread while another pushes without pause.
     * `tap(round)` taps and answers the check that must still hold after two
     * more pushes have landed. Answers how many checks failed.
     */
    private fun racePushes(service: FakePartyService, tap: (Int) -> () -> Boolean): Int {
        val pushes = AtomicInteger()
        val stop = AtomicBoolean(false)
        val rust = Thread {
            var n = 0
            while (!stop.get()) {
                service.push(hostState(link = "https://neezer.lan/party/p${n++ % 7}"))
                pushes.incrementAndGet()
            }
        }
        rust.start()
        var lost = 0
        try {
            repeat(ROUNDS) { round ->
                val holds = tap(round)
                val seen = pushes.get()
                while (pushes.get() < seen + 2 && rust.isAlive) Thread.onSpinWait()
                if (!holds()) lost++
            }
        } finally {
            stop.set(true)
            rust.join()
        }
        return lost
    }

    private companion object {
        const val ROUNDS = 2_000
    }
}
