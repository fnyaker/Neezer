package org.nsupysonic.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class YieldGateTest {
    private fun clock() = { System.nanoTime() / 1_000_000 }

    @Test
    fun aLeaseHoldsUntilItEnds() {
        val g = YieldGate(clock())
        g.hold(300)
        assertTrue(g.yielding())
        val t0 = System.nanoTime()
        assertTrue(g.awaitClear { false })
        val waited = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited $waited ms", waited in 250..30_000)
        assertFalse(g.yielding())
    }

    @Test
    fun endingTheLeaseWakesTheDownloadAtOnce() {
        val g = YieldGate(clock())
        g.hold(30_000)
        thread { Thread.sleep(100); g.hold(0) }
        val t0 = System.nanoTime()
        assertTrue(g.awaitClear { false })
        val waited = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited $waited ms", waited < 15_000)
    }

    @Test
    fun aCancelledDownloadStopsWaiting() {
        val g = YieldGate(clock())
        g.hold(30_000)
        var stop = false
        thread { Thread.sleep(100); stop = true }
        val t0 = System.nanoTime()
        assertFalse(g.awaitClear { stop })
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000)
    }

    @Test
    fun aDeadPageCannotHoldForEver() {
        var now = 0L
        val g = YieldGate { now }
        g.hold(10 * 60_000L)
        now = 59_000
        assertTrue(g.yielding())
        now = 60_001
        assertFalse(g.yielding())
    }

    @Test
    fun theTrickleIsFourKilobytesASecond() {
        val g = YieldGate(clock())
        g.hold(30_000)
        val t0 = System.nanoTime()
        g.trickle(2048) // half a trickle step: half a second
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("paused $ms ms", ms in 450..15_000)
        assertEquals(4096, YieldGate.TRICKLE_BYTES)
        assertEquals(1000L, YieldGate.TRICKLE_MS)
    }

    @Test
    fun noLeaseNoPause() {
        val g = YieldGate(clock())
        val t0 = System.nanoTime()
        g.trickle(1 shl 20)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 60_000) // a trickle of this would be 256 s
    }

    @Test
    fun theTrickleEndsWithTheLease() {
        val g = YieldGate(clock())
        g.hold(30_000)
        thread { Thread.sleep(100); g.hold(0) }
        val t0 = System.nanoTime()
        g.trickle(1 shl 20) // would be 256 s
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000)
    }

    // The app's own player holds the link too (A3): behind a locked screen the
    // page's renewal (a setInterval and the element's events) stops, its 45 s
    // lease expired, and the downloads went back to full speed against the very
    // stream ExoPlayer was reading.

    @Test
    fun thePlayersHoldDoesNotExpireWithThePagesLease() {
        var now = 0L
        val g = YieldGate { now }
        g.hold(45_000)
        g.holdPlayer(true)
        now = 46_000 // the page's lease, unrenewed (a frozen page): gone
        assertTrue("the app's player is still reading the stream", g.yielding())
        now = 10 * 60_000L
        assertTrue("ten minutes behind a locked screen", g.yielding())
        g.holdPlayer(false)
        assertFalse(g.yielding())
    }

    @Test
    fun thePageEndingItsLeaseDoesNotFreeThePlayersHold() {
        var now = 0L
        val g = YieldGate { now }
        g.holdPlayer(true)
        g.hold(45_000)
        g.hold(0) // the page says it is done, or died and its lease expired
        assertTrue(g.yielding())
        g.holdPlayer(false)
        assertFalse(g.yielding())
    }

    @Test
    fun thePlayerLettingGoDoesNotCutThePagesLease() {
        var now = 0L
        val g = YieldGate { now }
        g.hold(45_000)
        g.holdPlayer(true)
        g.holdPlayer(false)
        assertTrue("the page still holds its own lease", g.yielding())
        now = 46_000
        assertFalse(g.yielding())
    }

    @Test
    fun aDownloadWaitingOnThePlayerWakesWhenItLetsGo() {
        val g = YieldGate(clock())
        g.holdPlayer(true)
        thread { Thread.sleep(100); g.holdPlayer(false) }
        val t0 = System.nanoTime()
        assertTrue(g.awaitClear { false })
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000)
    }

    @Test
    fun aPlayersHoldIsNotRenewedByThePagesLease() {
        // The page renewing must not make the player's hold look timed, and a
        // trickled read must still end when the player lets go.
        var now = 0L
        val g = YieldGate { now }
        g.holdPlayer(true)
        g.hold(45_000)
        now = 10_000
        g.hold(45_000) // renewed, as a live page does
        assertTrue(g.yielding())
        g.holdPlayer(false)
        assertTrue(g.yielding())
        now = 56_000
        assertFalse(g.yielding())
    }
}
