package fr.neezer.mobile.feature.discovery

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.SortKey

/**
 * The shelf page's rules: a card click costs no request, a deep link asks the
 * SPA's own two, the search folds accents, and the sort and the arrow reorder the
 * window the person is reading.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReleaseShelfModelTest {
    private fun TestScope.harness(
        kind: String = "artists",
        service: FakeDiscoveryService = FakeDiscoveryService(),
        player: FakePlayPort = FakePlayPort(),
    ): Pair<ReleaseShelfModel, FakeDiscoveryService> {
        // UNCONFINED, and that is the point: a model's `launch` (a read, a
        // discovery) runs to completion EAGERLY, so a test never depends on how
        // many dispatch rounds a `channelFlow` needs — measured: the same six
        // `ExplorerModelTest` cases passed on this machine and failed on the CI
        // runner's JDK 17, because `advanceUntilIdle()` returned before a
        // `withContext` continuation had run.
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val model = ReleaseShelfModel(
            kind = kind,
            service = service,
            player = player,
            scope = CoroutineScope(dispatcher),
            // `Dispatchers.Unconfined`, NOT the test dispatcher: the model's
            // `io` seam exists so the app keeps FFI calls off the main thread,
            // and a `withContext` onto a TEST dispatcher is a task only
            // `advanceUntilIdle` can run — measured on the CI runner (JDK 17),
            // where the same six cases queued the continuation on a scheduler
            // the test never advanced and the panel stayed `pending` for five
            // seconds. Unconfined runs the block inline, on every machine.
            io = Dispatchers.Unconfined,
        )
        return model to service
    }

    /** A card click: the kept page paints at once, and the refresh is the feed's. */
    @Test
    fun aCardClickPaintsTheKeptPageAndRefreshesWithTheFeed() = runTest {
        val (model, service) = harness()
        model.load()
        advanceUntilIdle()
        assertEquals("the kept page, then the fresh one", 2, service.shelfReads)
        assertEquals("a deep link asks the feed, the SPA's own request", 1, service.feedReads)
        assertEquals("3 titres · 2 sorties", model.state.value.page?.facts)
        assertEquals(3, model.state.value.rowCount)
        assertFalse(model.state.value.stale)
    }

    /** A page that fails with nothing kept is the cause; the retry asks again. */
    @Test
    fun aPageThatFailsWithNothingKeptSaysWhy() = runTest {
        var attempts = 0
        val service = FakeDiscoveryService(
            page = null,
            feed = {
                attempts++
                if (attempts < 2) throw RuntimeException("Le serveur ne répond pas") else DiscoveryFixtures.releases()
            },
        )
        val (model, _) = harness(service = service)
        model.load()
        advanceUntilIdle()
        val failed = model.state.value.screen as fr.neezer.mobile.bridge.ScreenState.Failed
        assertEquals("Le serveur ne répond pas", failed.cause)

        service.page = DiscoveryFixtures.shelfPage()
        model.retry()
        advanceUntilIdle()
        assertTrue(model.state.value.screen is fr.neezer.mobile.bridge.ScreenState.Ready)
    }

    /** The search folds: "voisin" finds "Voisin", and nothing else is left. */
    @Test
    fun theSearchFoldsAccentsAndNarrowsTheWindow() = runTest {
        val (model, _) = harness()
        model.load()
        advanceUntilIdle()

        model.search("voisin")
        advanceUntilIdle()
        assertEquals(1, model.state.value.rowCount)
        assertEquals("Voisin", model.state.value.rows.single().title)
        assertTrue(model.state.value.searching)

        model.search("")
        advanceUntilIdle()
        assertEquals(3, model.state.value.rowCount)
        assertFalse(model.state.value.searching)
    }

    /** The sort and the arrow reorder the same rows; the duration sort is the scale. */
    @Test
    fun theSortAndTheReverseReorderTheRows() = runTest {
        val (model, _) = harness()
        model.load()
        advanceUntilIdle()

        model.sort("title")
        advanceUntilIdle()
        assertEquals(
            listOf("Ouverture", "Suite", "Voisin"),
            model.state.value.rows.map { it.title },
        )

        model.reverse()
        advanceUntilIdle()
        assertEquals(
            listOf("Voisin", "Suite", "Ouverture"),
            model.state.value.rows.map { it.title },
        )
        assertEquals(ReleaseShelfModel.sortKey("duration"), SortKey.DURATION)
        assertEquals(ReleaseShelfModel.sortKey("inconnu"), SortKey.POSITION)
    }

    /** « Lire » queues what is on screen, from the first; a row starts at its own index. */
    @Test
    fun playingQueuesTheWindowAtTheRightRow() = runTest {
        val player = FakePlayPort()
        val (model, _) = harness(player = player)
        model.load()
        advanceUntilIdle()

        model.playAll()
        assertEquals(3, player.played[0].rows.size)
        assertEquals("artists", player.played[0].id)

        model.playRow(model.state.value.rows[1])
        assertEquals(1, player.played[1].start)
        assertEquals(3, player.played[1].rows.size)

        model.queueNext(model.state.value.rows[0])
        assertEquals(1, player.queued.size)
    }

    /**
     * « Lire » and « Mélanger » queue the WHOLE shelf, and a row starts the
     * whole shelf at itself — not the 64 rows the list drew first (audit
     * 2026-12-03, finding 15). Before: 64 of 400, and a row past the window
     * could not be the start.
     */
    @Test
    fun playingQueuesTheWholeShelfNotTheFirstPage() = runTest {
        val all = (0 until 400).map { DiscoveryFixtures.row("Titre $it", it) }
        val service = FakeDiscoveryService(
            page = DiscoveryFixtures.shelfPage().copy(trackCount = 400, rows = PlainRows(all)),
        )
        val player = FakePlayPort()
        val (model, _) = harness(service = service, player = player)
        model.load()
        advanceUntilIdle()
        assertEquals("the list draws one page", ReleaseShelfModel.PAGE, model.state.value.rows.size)
        assertEquals(400, model.state.value.rowCount)

        model.playAll()
        advanceUntilIdle()
        assertEquals(400, player.played[0].rows.size)
        assertEquals(0, player.played[0].start)

        model.shuffle()
        advanceUntilIdle()
        assertEquals(400, player.played[1].rows.size)

        model.playRow(model.state.value.rows[10])
        advanceUntilIdle()
        assertEquals(400, player.played[2].rows.size)
        assertEquals(10, player.played[2].start)

        // In the order shown: the reversed shelf is queued reversed, whole.
        model.reverse()
        advanceUntilIdle()
        model.playAll()
        advanceUntilIdle()
        assertEquals(400, player.played[3].rows.size)
        assertEquals("Titre 399", player.played[3].rows.first().title)
    }

    /**
     * A slow « v » that finishes AFTER « voisin »: the list shows « voisin »'s
     * answer, never the older prefix's (audit 2026-12-03, finding 15).
     *
     * The FFI pool is [ManualPool]: the test runs its queued calls newest
     * first, which is the order a real pool can finish them in. Before: two
     * live re-projections on the one handle, the older filter ran last, and
     * the list kept 2 rows (« Ouverture », « Voisin ») under « voisin ». Now:
     * the older job is cancelled, the handle is taken in turn, 1 row.
     */
    @Test
    fun aSlowerOlderSearchNeverPaintsOverTheNewerOne() {
        val pool = ManualPool()
        val page = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = ReleaseShelfModel(
            kind = "artists",
            service = FakeDiscoveryService(),
            player = FakePlayPort(),
            scope = page,
            io = pool,
        )
        try {
            model.load()
            pool.drainNewestFirst()
            assertEquals(3, model.state.value.rowCount)

            model.search("v")
            model.search("voisin")
            pool.drainNewestFirst()

            assertEquals("voisin", model.state.value.query)
            assertEquals(listOf("Voisin"), model.state.value.rows.map { it.title })
            assertEquals(1, model.state.value.rowCount)
        } finally {
            page.cancel()
        }
    }

    /** An unknown shelf is the first one, never a blank page (`ReleaseShelf.svelte#key`). */
    @Test
    fun anUnknownShelfFallsBackToTheFirst() {
        assertEquals("artists", shelfKindOrFirst("favorites"))
        assertEquals("artists", shelfKindOrFirst("artists"))
        assertEquals("discovery", shelfKindOrFirst("discovery"))
    }
}

/**
 * A dispatcher whose tasks wait in a queue until the test runs them, in the
 * order it chooses: how a real `Dispatchers.IO` can finish two FFI calls in the
 * other order, reproduced without a thread or a clock.
 */
private class ManualPool : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    /** Runs the queued tasks newest first, and what they queue, until none is left. */
    fun drainNewestFirst() {
        var guard = 0
        while (queue.isNotEmpty()) {
            check(++guard < 10_000) { "the pool never drained" }
            queue.removeAt(queue.lastIndex).run()
        }
    }
}
