package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzLikes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The playlist page's writes against the two ways they were lost (audit
 * 2026-12-03, findings 3 and 11), on the virtual clock.
 *
 * - **Leaving the page never cancels a write.** The page's scope is the
 *   entry's `rememberCoroutineScope()`, cancelled in the very disposal that
 *   calls `leaveScreen()`; [Harness.leave] does both, in that order. Every
 *   write runs on the process's scope ([Harness.writes] here).
 * - **A change made elsewhere is read before the next edit.** The track menu's
 *   « Ajouter à une playlist » bumps `NzLibrary.playlistVersion(id)`; the fake
 *   server answers a `409` to a write sent from an older read, exactly as the
 *   core's `playlist_save_*` do.
 *
 * The "before" numbers in the comments are the old code's, read from it
 * (`PlaylistModel` before this change): a channel consumer launched on the
 * page's scope, no stamp.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistWritesTest {
    private class Harness(test: TestScope, stamp: ((String) -> Long)?) {
        /** The page's scope: what the entry's `rememberCoroutineScope()` is. */
        val page = CoroutineScope(StandardTestDispatcher(test.testScheduler))

        /** The process's write scope (`NzWrites.scope`), stood in for. */
        val writes = CoroutineScope(StandardTestDispatcher(test.testScheduler))
        val service = FakePlaylistService()
        val toasts = mutableListOf<String>()
        var elsewhere = 0L

        val model = PlaylistModel(
            service = service,
            player = FakePlayer(),
            sharer = FakeSharer(),
            scope = page,
            io = Dispatchers.Unconfined,
            toast = { text, _ -> toasts += text },
            writeScope = writes,
            changedElsewhere = stamp ?: { _: String -> elsewhere },
        )

        /** « Retour »: `DisposableEffect.onDispose` then the composition's scope. */
        fun leave() {
            model.leaveScreen()
            page.cancel()
        }

        fun close() {
            page.cancel()
            writes.cancel()
        }
    }

    private var harness: Harness? = null

    private fun TestScope.harness(stamp: ((String) -> Long)? = null): Harness =
        Harness(this, stamp).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
        NzLikes.forget()
    }

    private fun PlaylistModel.titleAt(index: Int): String =
        state.value.rows!!.source.window(index, 1).first().title

    /** A drag let go, then « retour » inside the 400 ms window: the order is still sent. */
    @Test
    fun aDragLetGoJustBeforeLeavingIsStillSaved() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        h.model.toggleEdit()

        h.model.move(0, 2)
        runCurrent()
        assertEquals("the PUT waits its window", 0, h.service.orderSaves)

        h.leave()
        advanceUntilIdle()
        // Before: 0 — the flush went into a channel whose consumer died in the
        // same disposal. Now: the one PUT.
        assertEquals(1, h.service.orderSaves)
    }

    /** A removal tapped right before « retour »: the row leaves the server too. */
    @Test
    fun aRemovalTappedRightBeforeLeavingReachesTheServer() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        h.model.toggleEdit()

        h.model.removeAt(3)
        h.leave()
        advanceUntilIdle()
        // Before: 0 cuts and 0 DELETE (the launch was on the cancelled scope).
        assertEquals(1, h.service.cuts)
        assertEquals(1, h.service.calls.count { it == "saveCut" })
        assertEquals(1, h.service.landed)
    }

    /** A DELETE already in flight when the page goes: it lands, and nothing is put back. */
    @Test
    fun aRemovalInFlightWhenThePageGoesStillLands() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        h.model.toggleEdit()
        val gate = CompletableDeferred<Unit>()
        h.service.writeGate = gate

        h.model.removeAt(3)
        runCurrent()
        assertEquals("the request is in flight", 0, h.service.landed)
        h.leave()
        gate.complete(Unit)
        advanceUntilIdle()
        // Before: 0 — the suspended call was cancelled under the request.
        assertEquals(1, h.service.landed)
        assertFalse("no failure was invented", h.toasts.any { it.contains("retiré") })
    }

    /** A heart tapped, then « retour » while its request flies: the like lands, the heart stays. */
    @Test
    fun aHeartInFlightWhenThePageGoesStillLands() = runTest {
        NzLikes.forget()
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        h.service.writeGate = gate
        val row = PlaylistFixtures.track(7)

        h.model.toggleLike(row)
        runCurrent()
        h.leave()
        gate.complete(Unit)
        advanceUntilIdle()
        // Before: [] — the write was cancelled; the heart showed filled anyway.
        assertEquals(listOf(row.key to true), h.service.likes)
        assertTrue(NzLikes.liked(row.key, false))
    }

    /** A rename saved, then « retour » at once: the PATCH is still sent. */
    @Test
    fun aRenameSavedRightBeforeLeavingIsSent() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        h.model.openMeta()
        h.model.onTitle("Nouveau nom")

        h.model.saveMeta()
        h.leave()
        advanceUntilIdle()
        // Before: 0 — queued on the dead consumer.
        assertEquals(1, h.service.calls.count { it == "edit:Nouveau nom" })
    }

    /**
     * No drag, no order: « Terminé » and leaving send nothing. The flush used to
     * PUT the whole order (4 000 ids) every time — hidden only because the dying
     * scope cancelled it on exit; on the process's scope it would have gone.
     */
    @Test
    fun leavingWithoutADragSendsNoOrder() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()

        h.model.toggleEdit()
        h.model.toggleEdit()
        advanceUntilIdle()
        // Before: 1 PUT for a « Terminé » without a single drag.
        assertEquals(0, h.service.orderSaves)

        h.model.leaveScreen()
        advanceUntilIdle()
        assertEquals("leaving sends nothing either", 0, h.service.orderSaves)
    }

    /**
     * The track menu added a title to THIS playlist (under its sheet): the page
     * reads it again once, and a library move for anything else costs nothing.
     */
    @Test
    fun aChangeMadeElsewhereIsReadOnceWhenThePageChecks() = runTest {
        val h = harness()
        h.model.start("pl-1")
        advanceUntilIdle()
        val reads = { h.service.calls.count { it == "playlist" } }
        assertEquals(1, reads())

        h.model.checkElsewhere()
        advanceUntilIdle()
        assertEquals("nothing moved: no request", 1, reads())

        h.service.page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks() + PlaylistFixtures.track(9_999)),
            meta = PlaylistFixtures.meta(version = 2u),
        )
        h.elsewhere = 1
        h.model.checkElsewhere()
        advanceUntilIdle()
        // Before: the page kept 4 000 rows until it was reopened.
        assertEquals(2, reads())
        assertEquals(4_001, h.model.state.value.trackCount)

        h.model.checkElsewhere()
        advanceUntilIdle()
        assertEquals("seen once, read once", 2, reads())
    }

    /** The real stamp: `NzLibrary.playlistChanged(id)` for this id moves the page, another id does not. */
    @Test
    fun theLibraryStampOfThisPlaylistIsWhatThePageWatches() = runTest {
        val id = "pl-stamp-${System.nanoTime()}"
        val h = harness(stamp = NzLibrary::playlistVersion)
        h.model.start(id)
        advanceUntilIdle()
        val reads = { h.service.calls.count { it == "playlist" } }

        NzLibrary.playlistChanged("$id-autre")
        h.model.checkElsewhere()
        advanceUntilIdle()
        assertEquals("another playlist: no request", 1, reads())

        NzLibrary.playlistChanged(id)
        h.model.checkElsewhere()
        advanceUntilIdle()
        assertEquals(2, reads())
    }

    /**
     * The stamp moved but the page has not read again yet, and the person
     * removes a row: the page reads first, finds the SAME row again, and the
     * DELETE carries the server's version — no `409`, no undone edit.
     *
     * Elsewhere, a title landed at the TOP, so every index moved by one.
     */
    @Test
    fun anEditAfterAChangeElsewhereReadsFirstAndHitsTheRightRow() = runTest {
        val h = harness()
        h.service.serverVersion = 1u
        h.model.start("pl-1")
        advanceUntilIdle()
        h.model.toggleEdit()
        assertEquals("Titre 3", h.model.titleAt(3))

        h.service.page = PlaylistFixtures.page(
            rows = FakeRows(listOf(PlaylistFixtures.track(9_999)) + PlaylistFixtures.tracks()),
            meta = PlaylistFixtures.meta(version = 2u),
        )
        h.service.serverVersion = 2u
        h.elsewhere = 1

        h.model.removeAt(3)
        advanceUntilIdle()
        // Before: 1 stale write (« La playlist a changé entre-temps », the cut
        // undone) and « Titre 2 » removed instead of « Titre 3 ». Now: 0.
        assertEquals(0, h.service.staleConflicts)
        assertFalse(h.toasts.toString(), h.toasts.any { it.contains("changé entre-temps") })
        assertEquals("one read before the cut", 2, h.service.calls.count { it == "playlist" })
        assertTrue(h.service.calls.lastIndexOf("playlist") < h.service.calls.indexOf("cut"))
        assertEquals(4_000, h.model.state.value.trackCount)
        assertEquals("Titre 2", h.model.titleAt(3))
        assertEquals("Titre 4", h.model.titleAt(4))
    }

    /** An append after a change elsewhere: read first, then ONE append, no `409`. */
    @Test
    fun anAppendAfterAChangeElsewhereCarriesTheServersVersion() = runTest {
        val h = harness()
        h.service.serverVersion = 1u
        h.model.start("pl-1")
        advanceUntilIdle()

        h.service.page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks() + PlaylistFixtures.track(9_999)),
            meta = PlaylistFixtures.meta(version = 2u),
        )
        h.service.serverVersion = 2u
        h.elsewhere = 1

        h.model.addTracks(listOf(PlaylistFixtures.track(8_888)))
        advanceUntilIdle()
        // Before: 1 stale write, the append undone.
        assertEquals(0, h.service.staleConflicts)
        assertEquals(1, h.service.appends)
        assertEquals(4_002, h.model.state.value.trackCount)
    }
}
